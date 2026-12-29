package org.securechat.mobile.core.community;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.securechat.mobile.crypto.Primitives;

/**
 * 群消息正文的 AEAD 封装与稳定明文编码。
 *
 * <p>密文载荷格式（自描述版本）：</p>
 * <pre>
 *   byte 0       载荷版本 0x01
 *   byte 1..12   随机 12 字节 nonce
 *   byte 13..    ChaCha20-Poly1305 密文 + 16 字节认证标签
 * </pre>
 *
 * <p>AEAD 附加认证数据固定为 UTF-8 字符串
 * {@code "burrow-group-msg-v1|" + groupId}，同时绑定协议域、载荷版本和群 id。
 * 同一群密钥被误用于另一群、密文被篡改或 nonce 被改都会认证失败；版本字节被改
 * 会以不支持版本明确拒绝。</p>
 *
 * <p>明文格式（版本 0x01，定长 7 个字段，按 tag 升序）；每个字段是
 * {@code 1 字节 tag + 4 字节大端无符号长度 + 字段值}：</p>
 * <pre>
 *   0x01 明文版本
 *   0x07 字段数
 *   tag 1 msgId  UTF-8
 *   tag 2 dir    UTF-8（in / out / sys）
 *   tag 3 fromId UTF-8
 *   tag 4 from   UTF-8
 *   tag 5 text   UTF-8
 *   tag 6 ts     big-endian int64，必须 >= 0
 *   tag 7 read   1 字节，只能为 0 或 1
 * </pre>
 *
 * <p>明文编码不含 JSON 解析器依赖；字段缺失、重复、乱序、未知 tag、尾随字节、
 * 长度不匹配、非法 UTF-8 或超限都会抛出 {@link GroupMessageException}。</p>
 */
public final class GroupMessageCrypto {
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BYTES = 16;
    public static final int HEADER_BYTES = 1 + NONCE_BYTES;
    public static final int PAYLOAD_VERSION = 1;
    public static final int MESSAGE_VERSION = 1;
    public static final String AD_PREFIX = "burrow-group-msg-v1|";

    public static final int MAX_GROUP_ID_BYTES = 512;
    public static final int MAX_MSG_ID_BYTES = 128;
    public static final int MAX_DIR_BYTES = 16;
    public static final int MAX_FROM_ID_BYTES = 128;
    public static final int MAX_FROM_BYTES = 256;
    public static final int MAX_TEXT_BYTES = 0xFFFF;

    /**
     * 原始字节加密接口允许的最大明文。字段编码后的消息明文也受此上限约束。
     */
    public static final int MAX_PLAINTEXT_BYTES = 128 * 1024;
    public static final int MAX_PAYLOAD_BYTES =
            HEADER_BYTES + MAX_PLAINTEXT_BYTES + TAG_BYTES;

    private static final int FIELD_COUNT = 7;
    private static final int TAG_MSG_ID = 1;
    private static final int TAG_DIR = 2;
    private static final int TAG_FROM_ID = 3;
    private static final int TAG_FROM = 4;
    private static final int TAG_TEXT = 5;
    private static final int TAG_TS = 6;
    private static final int TAG_READ = 7;

    private GroupMessageCrypto() {}

    /**
     * 计算绑定 groupId 的 AEAD 附加认证数据。
     */
    public static byte[] associatedData(String groupId) {
        String id = requireGroupId(groupId);
        return (AD_PREFIX + id).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 用 32 字节群密钥加密任意原始明文字节。
     *
     * @return 版本字节 + 随机 nonce + ciphertext/tag；每次调用都生成新 nonce
     */
    public static byte[] encrypt(byte[] key, String groupId, byte[] plaintext) {
        requireKey(key);
        String id = requireGroupId(groupId);
        if (plaintext == null) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_PLAINTEXT,
                    "plaintext is null");
        }
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "plaintext exceeds " + MAX_PLAINTEXT_BYTES + " bytes");
        }
        byte[] nonce = Primitives.randomBytes(NONCE_BYTES);
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new IllegalStateException("nonce generator returned wrong length");
        }
        byte[] ad = associatedData(id);
        byte[] ciphertext;
        try {
            ciphertext = Primitives.aeadEncrypt(key, nonce, plaintext, ad);
        } catch (RuntimeException e) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_PLAINTEXT,
                    "AEAD encryption failed", e);
        }
        int expected = plaintext.length + TAG_BYTES;
        if (ciphertext == null || ciphertext.length != expected) {
            throw new IllegalStateException("AEAD returned unexpected ciphertext length");
        }
        byte[] payload = new byte[HEADER_BYTES + ciphertext.length];
        payload[0] = (byte) PAYLOAD_VERSION;
        System.arraycopy(nonce, 0, payload, 1, NONCE_BYTES);
        System.arraycopy(ciphertext, 0, payload, HEADER_BYTES, ciphertext.length);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "payload exceeds " + MAX_PAYLOAD_BYTES + " bytes");
        }
        return payload;
    }

    /**
     * 校验并解密原始字节载荷。任何格式错误或认证失败都会抛出
     * {@link GroupMessageException}，不存在返回 null/空数组的静默失败路径。
     */
    public static byte[] decrypt(byte[] key, String groupId, byte[] payload) {
        requireKey(key);
        String id = requireGroupId(groupId);
        if (payload == null || payload.length == 0) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_PAYLOAD,
                    "payload is empty");
        }
        if (payload.length < HEADER_BYTES + TAG_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_PAYLOAD,
                    "payload is truncated");
        }
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "payload exceeds " + MAX_PAYLOAD_BYTES + " bytes");
        }
        int version = payload[0] & 0xFF;
        if (version != PAYLOAD_VERSION) {
            throw new GroupMessageException(GroupMessageException.Reason.UNSUPPORTED_VERSION,
                    "unsupported payload version " + version);
        }
        byte[] nonce = Arrays.copyOfRange(payload, 1, HEADER_BYTES);
        byte[] ciphertext = Arrays.copyOfRange(payload, HEADER_BYTES, payload.length);
        byte[] plaintext;
        try {
            plaintext = Primitives.aeadDecrypt(key, nonce, ciphertext, associatedData(id));
        } catch (RuntimeException e) {
            throw new GroupMessageException(
                    GroupMessageException.Reason.AUTHENTICATION_FAILED,
                    "group message authentication failed "
                            + "(wrong key, wrong group, or tampered payload)", e);
        }
        if (plaintext == null || plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_PLAINTEXT,
                    "decrypted plaintext exceeds limit");
        }
        return plaintext;
    }

    /**
     * 将消息元数据编码为稳定的二进制明文。调用方随后可用
     * {@link #encrypt(byte[], String, byte[])} 加密，或使用
     * {@link #encryptMessage(byte[], String, GroupMessage)} 一步完成。
     */
    public static byte[] encode(GroupMessage message) {
        validateMessage(message);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MESSAGE_VERSION);
        out.write(FIELD_COUNT);
        writeField(out, TAG_MSG_ID, strictUtf8(message.msgId, "msgId",
                GroupMessageException.Reason.INVALID_MESSAGE));
        writeField(out, TAG_DIR, strictUtf8(message.dir, "dir",
                GroupMessageException.Reason.INVALID_MESSAGE));
        writeField(out, TAG_FROM_ID, strictUtf8(message.fromId, "fromId",
                GroupMessageException.Reason.INVALID_MESSAGE));
        writeField(out, TAG_FROM, strictUtf8(message.from, "from",
                GroupMessageException.Reason.INVALID_MESSAGE));
        writeField(out, TAG_TEXT, strictUtf8(message.text, "text",
                GroupMessageException.Reason.INVALID_MESSAGE));
        writeField(out, TAG_TS, longBytes(message.ts));
        writeField(out, TAG_READ, new byte[]{(byte) (message.read ? 1 : 0)});
        byte[] plaintext = out.toByteArray();
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "encoded message exceeds " + MAX_PLAINTEXT_BYTES + " bytes");
        }
        return plaintext;
    }

    /**
     * 解码并严格校验明文。返回新构造的不可变 {@link GroupMessage}。
     */
    public static GroupMessage decode(byte[] plaintext) {
        if (plaintext == null || plaintext.length == 0) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_MESSAGE,
                    "message plaintext is empty");
        }
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "message plaintext exceeds " + MAX_PLAINTEXT_BYTES + " bytes");
        }
        int version = plaintext[0] & 0xFF;
        if (version != MESSAGE_VERSION) {
            throw new GroupMessageException(GroupMessageException.Reason.UNSUPPORTED_VERSION,
                    "unsupported message encoding version " + version);
        }
        if (plaintext.length < 2
                || (plaintext[1] & 0xFF) != FIELD_COUNT) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_MESSAGE,
                    "message must contain exactly " + FIELD_COUNT + " fields");
        }

        byte[][] values = new byte[FIELD_COUNT + 1][];
        int pos = 2;
        for (int expectedTag = 1; expectedTag <= FIELD_COUNT; expectedTag++) {
            if (plaintext.length - pos < 5) {
                throw invalidMessage("truncated field header for tag " + expectedTag);
            }
            int tag = plaintext[pos] & 0xFF;
            if (tag != expectedTag) {
                throw invalidMessage("expected field tag " + expectedTag
                        + " but found " + tag + " (missing, duplicate, unknown, or reordered)");
            }
            long length = readU32(plaintext, pos + 1);
            pos += 5;
            if (length > (long) (plaintext.length - pos)) {
                throw invalidMessage("truncated value for field tag " + expectedTag);
            }
            values[expectedTag] = Arrays.copyOfRange(plaintext, pos, pos + (int) length);
            pos += (int) length;
        }
        if (pos != plaintext.length) {
            throw invalidMessage("trailing bytes after message fields");
        }

        requireFieldLimit(values[TAG_MSG_ID], MAX_MSG_ID_BYTES, "msgId");
        requireFieldLimit(values[TAG_DIR], MAX_DIR_BYTES, "dir");
        requireFieldLimit(values[TAG_FROM_ID], MAX_FROM_ID_BYTES, "fromId");
        requireFieldLimit(values[TAG_FROM], MAX_FROM_BYTES, "from");
        requireFieldLimit(values[TAG_TEXT], MAX_TEXT_BYTES, "text");

        String msgId = decodeStrictUtf8(values[TAG_MSG_ID], "msgId");
        String dir = decodeStrictUtf8(values[TAG_DIR], "dir");
        String fromId = decodeStrictUtf8(values[TAG_FROM_ID], "fromId");
        String from = decodeStrictUtf8(values[TAG_FROM], "from");
        String text = decodeStrictUtf8(values[TAG_TEXT], "text");
        if (values[TAG_TS].length != 8) {
            throw invalidMessage("ts field must be exactly 8 bytes");
        }
        long ts = readLong(values[TAG_TS], 0);
        if (values[TAG_READ].length != 1) {
            throw invalidMessage("read field must be exactly 1 byte");
        }
        int readByte = values[TAG_READ][0] & 0xFF;
        if (readByte != 0 && readByte != 1) {
            throw invalidMessage("read field must be 0 or 1");
        }
        return new GroupMessage(msgId, dir, fromId, from, text, ts, readByte == 1);
    }

    /**
     * 编码并用群密钥加密封装为事件 payload。
     */
    public static byte[] encryptMessage(byte[] key, String groupId, GroupMessage message) {
        byte[] plaintext = encode(message);
        return encrypt(key, groupId, plaintext);
    }

    /**
     * 验证并解密事件 payload，再解码为 {@link GroupMessage}。
     */
    public static GroupMessage decryptMessage(byte[] key, String groupId, byte[] payload) {
        return decode(decrypt(key, groupId, payload));
    }

    /**
     * 校验并规范化字段；供 {@link GroupMessage} 构造器调用。
     */
    static void validateMessage(GroupMessage message) {
        if (message == null) {
            throw invalidMessage("message is null");
        }
        requireText(message.msgId, "msgId");
        requireText(message.dir, "dir");
        requireNonNull(message.fromId, "fromId");
        requireNonNull(message.from, "from");
        requireText(message.text, "text");

        boolean system = GroupMessage.DIR_SYS.equals(message.dir);
        if (!system && !GroupMessage.DIR_IN.equals(message.dir)
                && !GroupMessage.DIR_OUT.equals(message.dir)) {
            throw invalidMessage("dir must be one of in, out, sys");
        }
        if (!system) {
            if (message.fromId.isEmpty()) {
                throw invalidMessage("fromId is empty for a non-system message");
            }
            if (message.from.isEmpty()) {
                throw invalidMessage("from is empty for a non-system message");
            }
            if (message.fromId.trim().isEmpty()) {
                throw invalidMessage("fromId is empty for a non-system message");
            }
            if (message.from.trim().isEmpty()) {
                throw invalidMessage("from is empty for a non-system message");
            }
        }
        if (message.ts < 0L) {
            throw invalidMessage("ts must be >= 0");
        }
        requireEncodedLimit(message.msgId, "msgId", MAX_MSG_ID_BYTES);
        requireEncodedLimit(message.dir, "dir", MAX_DIR_BYTES);
        requireEncodedLimit(message.fromId, "fromId", MAX_FROM_ID_BYTES);
        requireEncodedLimit(message.from, "from", MAX_FROM_BYTES);
        requireEncodedLimit(message.text, "text", MAX_TEXT_BYTES);
    }

    private static void requireText(String value, String field) {
        if (value == null) {
            throw invalidMessage(field + " is missing");
        }
        if (value.isEmpty()) {
            throw invalidMessage(field + " is empty");
        }
    }

    private static void requireNonNull(String value, String field) {
        if (value == null) {
            throw invalidMessage(field + " is missing");
        }
    }

    private static void requireEncodedLimit(String value, String field, int maxBytes) {
        int length = strictUtf8(value, field,
                GroupMessageException.Reason.INVALID_UTF8).length;
        if (length > maxBytes) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    field + " exceeds " + maxBytes + " UTF-8 bytes");
        }
    }

    private static void requireFieldLimit(byte[] value, int maxBytes, String field) {
        if (value.length > maxBytes) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    field + " exceeds " + maxBytes + " UTF-8 bytes");
        }
    }

    private static void requireKey(byte[] key) {
        if (key == null || key.length != KEY_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_KEY,
                    "group key must be exactly " + KEY_BYTES + " bytes");
        }
    }

    private static String requireGroupId(String groupId) {
        if (groupId == null || groupId.trim().isEmpty()) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_GROUP,
                    "groupId is empty");
        }
        byte[] utf8;
        try {
            utf8 = strictUtf8(groupId, "groupId",
                    GroupMessageException.Reason.INVALID_UTF8);
        } catch (GroupMessageException e) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_GROUP,
                    "groupId is not valid Unicode", e);
        }
        if (utf8.length > MAX_GROUP_ID_BYTES) {
            throw new GroupMessageException(GroupMessageException.Reason.LIMIT_EXCEEDED,
                    "groupId exceeds " + MAX_GROUP_ID_BYTES + " UTF-8 bytes");
        }
        return groupId;
    }

    private static byte[] strictUtf8(String value, String field,
                                     GroupMessageException.Reason invalidReason) {
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(value));
            byte[] out = new byte[encoded.remaining()];
            encoded.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new GroupMessageException(invalidReason,
                    field + " contains invalid Unicode surrogate", e);
        }
    }

    private static String decodeStrictUtf8(byte[] bytes, String field) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new GroupMessageException(GroupMessageException.Reason.INVALID_UTF8,
                    field + " is not valid UTF-8", e);
        }
    }

    private static void writeField(ByteArrayOutputStream out, int tag, byte[] value) {
        out.write(tag & 0xFF);
        out.write((value.length >>> 24) & 0xFF);
        out.write((value.length >>> 16) & 0xFF);
        out.write((value.length >>> 8) & 0xFF);
        out.write(value.length & 0xFF);
        out.write(value, 0, value.length);
    }

    private static byte[] longBytes(long value) {
        return new byte[]{
                (byte) (value >>> 56), (byte) (value >>> 48),
                (byte) (value >>> 40), (byte) (value >>> 32),
                (byte) (value >>> 24), (byte) (value >>> 16),
                (byte) (value >>> 8), (byte) value
        };
    }

    private static long readU32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | (long) (data[offset + 3] & 0xFF);
    }

    private static long readLong(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 56)
                | ((long) (data[offset + 1] & 0xFF) << 48)
                | ((long) (data[offset + 2] & 0xFF) << 40)
                | ((long) (data[offset + 3] & 0xFF) << 32)
                | ((long) (data[offset + 4] & 0xFF) << 24)
                | ((long) (data[offset + 5] & 0xFF) << 16)
                | ((long) (data[offset + 6] & 0xFF) << 8)
                | (long) (data[offset + 7] & 0xFF);
    }

    private static GroupMessageException invalidMessage(String message) {
        return new GroupMessageException(GroupMessageException.Reason.INVALID_MESSAGE,
                message);
    }
}
