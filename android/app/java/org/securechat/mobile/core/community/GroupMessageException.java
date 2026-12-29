package org.securechat.mobile.core.community;

/**
 * 群消息编码、密钥/参数校验或 AEAD 认证失败时抛出的明确异常。
 *
 * <p>该异常不会吞掉底层原因；{@link #getReason()} 给出可分支处理的失败类别，
 * message 中只包含字段名或格式信息，不包含群密钥、nonce 或明文。</p>
 */
public final class GroupMessageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public enum Reason {
        INVALID_KEY,
        INVALID_GROUP,
        INVALID_PLAINTEXT,
        INVALID_PAYLOAD,
        UNSUPPORTED_VERSION,
        AUTHENTICATION_FAILED,
        INVALID_MESSAGE,
        LIMIT_EXCEEDED,
        INVALID_UTF8
    }

    private final Reason reason;

    public GroupMessageException(Reason reason, String message) {
        super(message);
        if (reason == null) throw new IllegalArgumentException("reason");
        this.reason = reason;
    }

    public GroupMessageException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        if (reason == null) throw new IllegalArgumentException("reason");
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
